package com.ghatana.media.launcher;

import com.ghatana.audio.video.common.platform.WorkloadDelegationGateway;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class MediaJobWorkloadDelegationTest {
    private static final Instant NOW = Instant.parse("2026-12-07T12:00:00Z");

    @Test
    void usesUserBearerOnlyForCreateAndWorkerBearerForFreshAttemptRechecks() {
        var gateway = new FakeGateway();
        var workerTokens = new FakeWorkerTokens();
        var delegation = new MediaJobWorkloadDelegation(
                gateway, workerTokens, Clock.fixed(NOW, ZoneOffset.UTC));
        var create = new WorkloadDelegationGateway.CreateRequest(
                "tenant-1", "principal-1", "workspace-1", "media.operation.job.submit.v1", 1,
                "media.operation-slice.submit-job.v1", "job-1", 1, NOW.plusSeconds(300));

        assertThat(delegation.create(create, "verified.user.bearer")).hasValueSatisfying(outcome ->
                assertThat(outcome.decision()).isEqualTo(WorkloadDelegationGateway.Decision.ALLOWED));
        assertThat(gateway.createBearer).isEqualTo("verified.user.bearer");
        assertThat(gateway.createRequest).isEqualTo(create);

        var resolve = new WorkloadDelegationGateway.ResolveRequest(
                "tenant-1", "principal-1", "workspace-1", gateway.reference, "job-1", 1,
                "media.operation.job.submit.v1", 1,
                "media.operation-slice.submit-job.v1");
        assertThat(delegation.resolve(resolve)).hasValueSatisfying(outcome ->
                assertThat(outcome.decision()).isEqualTo(WorkloadDelegationGateway.Decision.ALLOWED));
        assertThat(gateway.resolveBearer).isEqualTo("worker.service.account.token");
        assertThat(gateway.resolveRequest).isEqualTo(resolve);

        gateway.staleResolve = true;
        assertThat(delegation.resolve(resolve)).isEmpty();
        gateway.staleResolve = false;
        gateway.resolveUnavailable = true;
        assertThat(delegation.resolve(resolve)).isEmpty();
    }

    @Test
    void requiredSwitchIsExactAndRejectsAmbiguousConfiguration() {
        assertThat(MediaJobWorkloadDelegation.required(Map.of())).isFalse();
        assertThat(MediaJobWorkloadDelegation.required(Map.of(
                MediaJobWorkloadDelegation.REQUIRED_ENV, "true"))).isTrue();
        assertThat(MediaJobWorkloadDelegation.required(Map.of(
                MediaJobWorkloadDelegation.REQUIRED_ENV, "false"))).isFalse();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> MediaJobWorkloadDelegation.required(Map.of(
                MediaJobWorkloadDelegation.REQUIRED_ENV, "TRUE")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static final class FakeWorkerTokens implements MediaJobWorkloadDelegation.WorkerTokenSource {
        @Override public boolean ready() { return true; }
        @Override public String currentToken() { return "worker.service.account.token"; }
    }

    private static final class FakeGateway implements WorkloadDelegationGateway {
        private final String reference = "shared-delegation-reference-123";
        private CreateRequest createRequest;
        private ResolveRequest resolveRequest;
        private String createBearer;
        private String resolveBearer;
        private boolean staleResolve;
        private boolean resolveUnavailable;

        @Override public boolean isEnabled() { return true; }

        @Override
        public Optional<Outcome> create(CreateRequest request, String userBearerToken) {
            createRequest = request;
            createBearer = userBearerToken;
            return Optional.of(allowed(request.jobId(), request.attempt(), request.operationRef(),
                    request.operationVersion(), request.operationScope(), request.expiresAt(), NOW));
        }

        @Override
        public Optional<Outcome> resolve(ResolveRequest request, String workerBearerToken) {
            resolveRequest = request;
            resolveBearer = workerBearerToken;
            if (resolveUnavailable) return Optional.empty();
            return Optional.of(new Outcome(Decision.ALLOWED, reference, request.jobId(), request.attempt(),
                    request.operationRef(), request.operationVersion(), request.operationScope(), "membership-rev-1",
                    staleResolve ? NOW.minusSeconds(60) : NOW, NOW.plusSeconds(300)));
        }

        private Outcome allowed(String jobId, int attempt, String operationRef, int operationVersion,
                String operationScope, Instant expiresAt, Instant checkedAt) {
            return new Outcome(Decision.ALLOWED, reference, jobId, attempt, operationRef,
                    operationVersion, operationScope, "membership-rev-1", checkedAt, expiresAt);
        }
    }
}
