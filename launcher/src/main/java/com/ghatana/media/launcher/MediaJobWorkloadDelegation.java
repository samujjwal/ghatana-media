package com.ghatana.media.launcher;

import com.ghatana.audio.video.common.platform.AuthGatewayClient;
import com.ghatana.audio.video.common.platform.WorkloadDelegationGateway;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Small Media adapter for Shared's user-issued, attempt-bound workload delegation contract. */
final class MediaJobWorkloadDelegation {
    static final String REQUIRED_ENV = "MEDIA_JOB_DELEGATION_REQUIRED";
    static final Duration MAX_RECHECK_AGE = Duration.ofSeconds(30);
    static final Duration CLOCK_SKEW = Duration.ofSeconds(5);

    interface WorkerTokenSource {
        boolean ready();
        String currentToken();
    }

    private final WorkloadDelegationGateway gateway;
    private final WorkerTokenSource tokenSource;
    private final Clock clock;

    MediaJobWorkloadDelegation(
            WorkloadDelegationGateway gateway,
            WorkerTokenSource tokenSource,
            Clock clock) {
        this.gateway = Objects.requireNonNull(gateway, "gateway");
        this.tokenSource = Objects.requireNonNull(tokenSource, "tokenSource");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    static boolean required(Map<String, String> environment) {
        Objects.requireNonNull(environment, "environment");
        String value = environment.get(REQUIRED_ENV);
        if (value == null || value.isEmpty() || "false".equals(value)) return false;
        if ("true".equals(value)) return true;
        throw new IllegalArgumentException(REQUIRED_ENV + " must be exactly true or false");
    }

    static Optional<MediaJobWorkloadDelegation> compose(
            Map<String, String> environment, WorkloadDelegationGateway gateway, Clock clock) {
        if (!required(environment)) return Optional.empty();
        if (gateway == null || !safeEnabled(gateway)) {
            throw new IllegalStateException("required Shared workload delegation is unavailable");
        }
        MediaJobWorkloadAccessTokenSource source = MediaJobWorkloadAccessTokenSource.fromEnvironment(environment)
                .orElseThrow(() -> new IllegalStateException(
                        REQUIRED_ENV + " requires a configured media-job-worker service account"));
        if (!source.ready()) {
            throw new IllegalStateException("required Media workload service-account secret is unavailable");
        }
        return Optional.of(new MediaJobWorkloadDelegation(gateway, source, clock));
    }

    boolean ready() {
        try {
            return safeEnabled(gateway) && tokenSource.ready();
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    Optional<WorkloadDelegationGateway.Outcome> create(
            WorkloadDelegationGateway.CreateRequest request, String userBearerToken) {
        if (!ready()) return Optional.empty();
        Optional<WorkloadDelegationGateway.Outcome> outcome;
        try {
            outcome = gateway.create(request, userBearerToken);
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
        if (outcome == null || outcome.isEmpty()) return Optional.empty();
        WorkloadDelegationGateway.Outcome allowed = outcome.orElseThrow();
        if (allowed.decision() != WorkloadDelegationGateway.Decision.ALLOWED) return outcome;
        Instant now = clock.instant();
        if (!allowed.matches(request) || !fresh(allowed.checkedAt(), now)
                || allowed.expiresAt() == null || !allowed.expiresAt().isAfter(now)) {
            return Optional.empty();
        }
        return outcome;
    }

    Optional<WorkloadDelegationGateway.Outcome> resolve(WorkloadDelegationGateway.ResolveRequest request) {
        if (!ready() || request == null) return Optional.empty();
        final String workerToken;
        try {
            workerToken = tokenSource.currentToken();
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
        Optional<WorkloadDelegationGateway.Outcome> outcome;
        try {
            outcome = gateway.resolve(request, workerToken);
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
        if (outcome == null || outcome.isEmpty()) return Optional.empty();
        WorkloadDelegationGateway.Outcome allowed = outcome.orElseThrow();
        if (allowed.decision() != WorkloadDelegationGateway.Decision.ALLOWED) return outcome;
        Instant now = clock.instant();
        if (!allowed.matches(request) || !fresh(allowed.checkedAt(), now)
                || allowed.expiresAt() == null || !allowed.expiresAt().isAfter(now)) {
            return Optional.empty();
        }
        return outcome;
    }

    private static boolean fresh(Instant checkedAt, Instant now) {
        return checkedAt != null
                && !checkedAt.isBefore(now.minus(MAX_RECHECK_AGE).minus(CLOCK_SKEW))
                && !checkedAt.isAfter(now.plus(CLOCK_SKEW));
    }

    private static boolean safeEnabled(WorkloadDelegationGateway gateway) {
        try { return gateway.isEnabled(); }
        catch (RuntimeException unavailable) { return false; }
    }
}
