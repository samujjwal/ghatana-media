package com.ghatana.media.launcher;

import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.AuthorizationDecision;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.AuthorizationStatus;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Failure;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.FeedException;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.JobReadback;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Operation;
import com.ghatana.media.runtime.MediaNativeLifecycleFeedContracts.Scope;
import com.ghatana.media.runtime.MediaSourceAuthorizationContracts.AuthenticatedPrincipal;
import com.ghatana.media.runtime.MediaVerifiedIdentityContracts.AssuranceSource;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MediaNativeLifecycleJobReadbackBindingTest {
    private static final Instant NOW = Instant.parse("2026-12-08T12:00:00Z");
    private static final String TENANT = "tenant-a";
    private static final String PRINCIPAL = "principal-a";
    private static final String AGGREGATE_REF = "r1_" + "a".repeat(64);
    private static final String OTHER_AGGREGATE_REF = "r1_" + "b".repeat(64);
    private static final String CANONICAL_JOB_ID = "job-internal-17";

    @Test
    void repeatedReadUsesTheSameScopedAggregateBindingAndReturnsOnlyTerminalProjection() {
        var store = mock(MediaNativeLifecycleFeedContracts.Store.class);
        var policy = authorizedPolicy();
        when(store.ready()).thenReturn(true);
        when(store.resolveTerminalJobPolicyTarget(scope(), AGGREGATE_REF)).thenReturn(CANONICAL_JOB_ID);
        when(store.readTerminalJob(scope(), AGGREGATE_REF, CANONICAL_JOB_ID))
                .thenReturn(new JobReadback(AGGREGATE_REF, "COMPLETED", 7, true));
        var service = service(store, policy);

        var first = service.readTerminalJob(scope(), AGGREGATE_REF);
        var retry = service.readTerminalJob(scope(), AGGREGATE_REF);

        assertThat(first.value()).isEqualTo(new JobReadback(AGGREGATE_REF, "COMPLETED", 7, true));
        assertThat(retry.value()).isEqualTo(first.value());
        assertThat(first.authorityRef()).isEqualTo("policy-decision");
        verify(policy, times(2)).authorize(Operation.TERMINAL_JOB_READBACK, scope(), AGGREGATE_REF);
        verify(store, times(2)).resolveTerminalJobPolicyTarget(scope(), AGGREGATE_REF);
        verify(store, times(2)).readTerminalJob(scope(), AGGREGATE_REF, CANONICAL_JOB_ID);
    }

    @Test
    void mismatchedStoreAggregateRefIsHiddenAsNotFound() {
        var store = mock(MediaNativeLifecycleFeedContracts.Store.class);
        var policy = authorizedPolicy();
        when(store.ready()).thenReturn(true);
        when(store.resolveTerminalJobPolicyTarget(scope(), AGGREGATE_REF)).thenReturn(CANONICAL_JOB_ID);
        when(store.readTerminalJob(scope(), AGGREGATE_REF, CANONICAL_JOB_ID))
                .thenReturn(new JobReadback(OTHER_AGGREGATE_REF, "COMPLETED", 7, true));
        var service = service(store, policy);

        assertThatThrownBy(() -> service.readTerminalJob(scope(), AGGREGATE_REF))
                .isInstanceOfSatisfying(FeedException.class,
                        failure -> assertThat(failure.failure()).isEqualTo(Failure.NOT_FOUND));

        verify(policy).authorize(Operation.TERMINAL_JOB_READBACK, scope(), AGGREGATE_REF);
        verify(store).resolveTerminalJobPolicyTarget(scope(), AGGREGATE_REF);
        verify(store).readTerminalJob(scope(), AGGREGATE_REF, CANONICAL_JOB_ID);
    }

    @Test
    void storeMustReturnTheOpenApiTerminalStateShape() {
        assertStoreReadbackRejected(new JobReadback(AGGREGATE_REF, "RUNNING", 7, true));
        assertStoreReadbackRejected(new JobReadback(AGGREGATE_REF, "COMPLETED", 7, false));
    }

    private static void assertStoreReadbackRejected(JobReadback readback) {
        var store = mock(MediaNativeLifecycleFeedContracts.Store.class);
        var policy = authorizedPolicy();
        when(store.ready()).thenReturn(true);
        when(store.resolveTerminalJobPolicyTarget(scope(), AGGREGATE_REF)).thenReturn(CANONICAL_JOB_ID);
        when(store.readTerminalJob(scope(), AGGREGATE_REF, CANONICAL_JOB_ID)).thenReturn(readback);
        var service = service(store, policy);

        assertThatThrownBy(() -> service.readTerminalJob(scope(), AGGREGATE_REF))
                .isInstanceOfSatisfying(FeedException.class,
                        failure -> assertThat(failure.failure()).isEqualTo(Failure.UNAVAILABLE));
    }

    private static MediaNativeLifecycleFeedContracts.Policy authorizedPolicy() {
        var policy = mock(MediaNativeLifecycleFeedContracts.Policy.class);
        when(policy.ready()).thenReturn(true);
        when(policy.workspaceAuthorizationReady()).thenReturn(true);
        when(policy.authorize(Operation.TERMINAL_JOB_READBACK, scope(), AGGREGATE_REF))
                .thenReturn(new AuthorizationDecision(AuthorizationStatus.ALLOW, "policy-decision"));
        return policy;
    }

    private static MediaNativeLifecycleFeedService service(
            MediaNativeLifecycleFeedContracts.Store store,
            MediaNativeLifecycleFeedContracts.Policy policy) {
        var service = new MediaNativeLifecycleFeedService(store, policy,
                Clock.fixed(NOW, ZoneOffset.UTC));
        service.configureWorkspaceAuthorization(true);
        return service;
    }

    private static Scope scope() {
        var principal = new AuthenticatedPrincipal(TENANT, PRINCIPAL, NOW, AssuranceSource.OIDC_VERIFIED);
        return new Scope(principal, 4L, "workspace-a", Operation.TERMINAL_JOB_READBACK.membershipScope(),
                "membership-r4", NOW, NOW.plusSeconds(60));
    }
}
